package ai.okou.android

import ai.okou.android.designsystem.components.statusandfeedback.OkouShimmerBrushCache
import ai.okou.android.designsystem.components.statusandfeedback.okouShimmer
import ai.okou.android.designsystem.foundations.OkouLightColors
import ai.okou.android.designsystem.foundations.OkouMotion
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.abs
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
internal class OkouShimmerTest {
    private val motion = TestMotionDurationScale()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

    @Test
    fun sharedClockTracksSubscribersPausesBelowStartedAndAvoidsRecomposition() {
        val owner = MutableLifecycleOwner()
        val platformScale = mutableFloatStateOf(1f)
        var count by mutableIntStateOf(0)
        var capturedClock: OkouAnimationClock? = null
        var blockCompositions = 0

        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                OkouTheme(dark = false) {
                    capturedClock = LocalOkouAnimationClock.current
                    CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                        Column {
                            repeat(count) { index ->
                                SideEffect { blockCompositions++ }
                                OkouSkeletonBlock(
                                    Modifier.width(120.dp).height(16.dp).testTag("block_$index"),
                                )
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

            val compositionsBeforeTicks = blockCompositions
            val startFrameMillis = clock.frameMillisState.longValue
            compose.mainClock.advanceTimeBy(OkouMotion.shimmerMillis / 4L)
            assertNotEquals(startFrameMillis, clock.frameMillisState.longValue)
            assertEquals(compositionsBeforeTicks, blockCompositions)

            compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
            compose.drawFrame()
            val pausedFrameMillis = clock.frameMillisState.longValue
            compose.mainClock.advanceTimeBy(OkouMotion.shimmerMillis / 4L)
            assertEquals(pausedFrameMillis, clock.frameMillisState.longValue)

            compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.STARTED }
            compose.mainClock.advanceTimeBy(OkouMotion.shimmerMillis / 4L)
            assertNotEquals(pausedFrameMillis, clock.frameMillisState.longValue)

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
    fun reducedMotionStopsFrameLoopSettlesIdleAndRendersStaticBlocks() {
        val platformScale = mutableFloatStateOf(0f)
        var capturedClock: OkouAnimationClock? = null

        compose.setContent {
            OkouTheme(dark = false) {
                capturedClock = LocalOkouAnimationClock.current
                CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                    Column {
                        repeat(3) { index ->
                            OkouSkeletonBlock(
                                Modifier.width(160.dp).height(32.dp).testTag("skeleton_$index"),
                            )
                        }
                        Box(
                            Modifier.size(160.dp, 32.dp)
                                .background(OkouLightColors.fillHover)
                                .okouShimmer(OkouLightColors.tokens.background)
                                .testTag("modifier_shimmer"),
                        )
                    }
                }
            }
        }

        // Settling idle under autoAdvance proves no infinite frame loop is active.
        compose.waitForIdle()
        val clock = requireNotNull(capturedClock)
        assertEquals(0, clock.subscriberCount)
        assertFalse(clock.active.value)

        val expectedSkeleton = OkouLightColors.tokens.skeleton
        val block = compose.onNodeWithTag("skeleton_0")
        assertEquals(expectedSkeleton, sampleCenter(block))
        compose.mainClock.advanceTimeBy(800L)
        assertEquals(expectedSkeleton, sampleCenter(block))
        compose.mainClock.advanceTimeBy(2_000L)
        assertEquals(expectedSkeleton, sampleCenter(block))

        // MotionDurationScale == 0f also suppresses shimmer when platform scale is 1f.
        compose.runOnIdle {
            Snapshot.withMutableSnapshot {
                motion.state.floatValue = 0f
                platformScale.floatValue = 1f
            }
        }
        compose.waitForIdle()
        assertEquals(0, clock.subscriberCount)
        assertFalse(clock.active.value)
        assertEquals(expectedSkeleton, sampleCenter(block))

        // Dynamic toggle to animated motion subscribes all blocks and sweeps; toggling back stops.
        compose.withManualClock {
            stepSnapshot { motion.state.floatValue = 1f }
            assertEquals(4, clock.subscriberCount)
            assertTrue(clock.active.value)

            val shades =
                List(8) {
                    compose.mainClock.advanceTimeBy(OkouMotion.shimmerMillis / 8L)
                    sampleCenter(block)
                }
            assertTrue("Expected shimmer to vary across frames: $shades", shades.toSet().size > 1)

            stepSnapshot { platformScale.floatValue = 0f }
            assertEquals(0, clock.subscriberCount)
            assertFalse(clock.active.value)
            assertEquals(expectedSkeleton, sampleCenter(block))
        }
        compose.waitForIdle()
    }

    @Test
    fun windowCoordinatedSweepStaysClippedInsideRoundedCorners() {
        val backdrop = Color(0xFF102030)
        val platformScale = mutableFloatStateOf(1f)

        compose.withManualClock {
            compose.setContent {
                OkouTheme(dark = false) {
                    CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                        Surface(color = backdrop) {
                            Row(horizontalArrangement = Arrangement.spacedBy(40.dp)) {
                                OkouSkeletonBlock(
                                    Modifier.size(160.dp, 48.dp).testTag("left_block"),
                                    cornerRadius = 16.dp,
                                )
                                OkouSkeletonBlock(
                                    Modifier.size(160.dp, 48.dp).testTag("right_block"),
                                    cornerRadius = 16.dp,
                                )
                            }
                        }
                    }
                }
            }

            val left = compose.onNodeWithTag("left_block")
            val right = compose.onNodeWithTag("right_block")
            val leftShades = mutableListOf<Color>()
            val rightShades = mutableListOf<Color>()

            repeat(16) {
                compose.mainClock.advanceTimeBy(OkouMotion.shimmerMillis / 16L)
                val leftPixels = left.captureToImage().toPixelMap()
                val rightPixels = right.captureToImage().toPixelMap()
                assertEquals(
                    "Rounded corner exterior must stay clean without a clip layer",
                    backdrop,
                    leftPixels[0, 0],
                )
                leftShades += leftPixels[leftPixels.width / 2, leftPixels.height / 2]
                rightShades += rightPixels[rightPixels.width / 2, rightPixels.height / 2]
            }

            assertTrue("Left block did not shimmer: $leftShades", leftShades.toSet().size > 1)
            assertTrue("Right block did not shimmer: $rightShades", rightShades.toSet().size > 1)
            val leftPeak = leftShades.indices.maxBy { luminance(leftShades[it]) }
            val rightPeak = rightShades.indices.maxBy { luminance(rightShades[it]) }
            assertTrue(
                "Expected left block (step $leftPeak) to peak before right block (step $rightPeak)",
                rightPeak > leftPeak,
            )

            stepSnapshot { platformScale.floatValue = 0f }
        }
    }

    @Test
    fun standaloneMaterialThemeWithoutOkouThemeShimmersAndStopsUnderReducedMotion() {
        val platformScale = mutableFloatStateOf(1f)
        var capturedClock: OkouAnimationClock? = OkouAnimationClock()

        compose.withManualClock {
            compose.setContent {
                MaterialTheme(colorScheme = lightColorScheme()) {
                    capturedClock = LocalOkouAnimationClock.current
                    CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                        Box(
                            Modifier.size(160.dp, 48.dp)
                                .background(OkouLightColors.fillHover)
                                .okouShimmer(OkouLightColors.tokens.background)
                                .testTag("standalone"),
                        )
                    }
                }
            }

            assertNull(capturedClock)
            val node = compose.onNodeWithTag("standalone")
            val shades =
                List(8) {
                    compose.mainClock.advanceTimeBy(OkouMotion.shimmerMillis / 8L)
                    sampleCenter(node)
                }
            assertTrue("Standalone okouShimmer did not animate: $shades", shades.toSet().size > 1)

            stepSnapshot { platformScale.floatValue = 0f }
            assertEquals(OkouLightColors.fillHover, sampleCenter(node))
            compose.mainClock.advanceTimeBy(800L)
            assertEquals(OkouLightColors.fillHover, sampleCenter(node))
        }
        compose.waitForIdle()
    }

    @Test
    fun shimmerBrushCacheCachesBrushesPerGroundAndInvalidatesOnBandChange() {
        val cache = OkouShimmerBrushCache()
        val warmGround = Color(0xFFF5F0E6)
        val firstWhite = cache.shimmerBrush(160f, Color.White)
        assertNotNull(firstWhite)
        assertSame(firstWhite, cache.shimmerBrush(160f, Color.White))

        val firstWarm = cache.shimmerBrush(160f, warmGround)
        assertNotSame(firstWhite, firstWarm)
        assertSame(firstWhite, cache.shimmerBrush(160f, Color.White))
        assertSame(firstWarm, cache.shimmerBrush(160f, warmGround))

        val resizedWhite = cache.shimmerBrush(220f, Color.White)
        assertNotSame(firstWhite, resizedWhite)
        assertSame(resizedWhite, cache.shimmerBrush(220f, Color.White))
    }

    @Test
    fun ancestorHorizontalScrollUpdatesWindowCoordinatedShimmerOrigin() {
        val platformScale = mutableFloatStateOf(1f)
        val scrollState = ScrollState(0)
        var scrollToAligned by mutableStateOf(false)

        compose.withManualClock {
            compose.setContent {
                OkouTheme(dark = false) {
                    CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                        LaunchedEffect(scrollToAligned) {
                            if (scrollToAligned) scrollState.scrollTo(300)
                        }
                        Column {
                            OkouSkeletonBlock(
                                Modifier.size(120.dp, 32.dp).testTag("stationary_block"),
                            )
                            Row(Modifier.width(400.dp).horizontalScroll(scrollState)) {
                                Spacer(Modifier.width(300.dp))
                                Box {
                                    OkouSkeletonBlock(
                                        Modifier.size(120.dp, 32.dp).testTag("scrolled_block"),
                                    )
                                }
                                Spacer(Modifier.width(300.dp))
                            }
                        }
                    }
                }
            }

            stepSnapshot { scrollToAligned = true }
            compose.drawFrame()

            val stationary = compose.onNodeWithTag("stationary_block")
            val scrolled = compose.onNodeWithTag("scrolled_block")
            assertEquals(0.dp, scrolled.getUnclippedBoundsInRoot().left)

            val stationaryShades = mutableListOf<Color>()
            val scrolledShades = mutableListOf<Color>()
            repeat(16) {
                compose.mainClock.advanceTimeBy(OkouMotion.shimmerMillis / 16L)
                stationaryShades += sampleCenter(stationary)
                scrolledShades += sampleCenter(scrolled)
            }

            assertTrue(
                "Stationary block did not shimmer: $stationaryShades",
                stationaryShades.toSet().size > 1,
            )
            assertTrue(
                "Scrolled block did not shimmer: $scrolledShades",
                scrolledShades.toSet().size > 1,
            )
            val stationaryPeak = stationaryShades.indices.maxBy { luminance(stationaryShades[it]) }
            val scrolledPeak = scrolledShades.indices.maxBy { luminance(scrolledShades[it]) }
            assertTrue(
                "Expected scrolled block (step $scrolledPeak) to stay in phase with stationary " +
                    "block (step $stationaryPeak)",
                abs(scrolledPeak - stationaryPeak) <= 1,
            )

            stepSnapshot { platformScale.floatValue = 0f }
        }
    }

    @Test
    fun nestedCreatedDestinationReleasesSharedShimmerClockWhileHostStaysResumed() {
        val platformScale = mutableFloatStateOf(1f)
        var destinationLifecycle by mutableStateOf(Lifecycle.State.CREATED)
        var capturedClock: OkouAnimationClock? = null

        compose.setContent {
            OkouTheme(dark = false) {
                capturedClock = LocalOkouAnimationClock.current
                CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                    LiveTransitionLayer(
                        active = false,
                        maxLifecycle = destinationLifecycle,
                        modifier = Modifier,
                    ) {
                        Column {
                            OkouSkeletonBlock(Modifier.size(120.dp, 24.dp))
                            Box(
                                Modifier.size(120.dp, 24.dp)
                                    .background(OkouLightColors.fillHover)
                                    .okouShimmer(OkouLightColors.tokens.background),
                            )
                        }
                    }
                }
            }
        }

        // Settling idle under autoAdvance proves a CREATED destination does not hold the clock.
        compose.waitForIdle()
        val clock = requireNotNull(capturedClock)
        assertEquals(0, clock.subscriberCount)
        assertFalse(clock.active.value)

        compose.withManualClock {
            stepSnapshot { destinationLifecycle = Lifecycle.State.STARTED }
            assertEquals(2, clock.subscriberCount)
            assertTrue(clock.active.value)

            compose.mainClock.advanceTimeBy(OkouMotion.shimmerMillis / 4L)
            assertNotEquals(0L, clock.frameMillisState.longValue)

            stepSnapshot { destinationLifecycle = Lifecycle.State.CREATED }
            assertEquals(0, clock.subscriberCount)
            assertFalse(clock.active.value)
        }
        compose.waitForIdle()
    }

    private fun stepSnapshot(update: () -> Unit) {
        compose.runOnIdle { Snapshot.withMutableSnapshot(update) }
        compose.drawFrame()
    }

    private fun sampleCenter(node: SemanticsNodeInteraction): Color {
        val pixels = node.captureToImage().toPixelMap()
        return pixels[pixels.width / 2, pixels.height / 2]
    }

    private fun luminance(color: Color): Float = color.red + color.green + color.blue

    private class MutableLifecycleOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)

        override val lifecycle: Lifecycle
            get() = registry
    }
}
