package ai.okou.android

import ai.okou.android.designsystem.components.statusandfeedback.*
import ai.okou.android.designsystem.foundations.*
import androidx.activity.ComponentActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.*
import kotlin.math.abs
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class OkouShimmerTest {
    private val motion = TestMotionDurationScale()
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

    @Test
    fun reducedMotionStopsFrameLoopSettlesIdleAndRendersStaticBlocks() {
        val platformScale = mutableFloatStateOf(0f)

        val clock =
            compose.setAnimationContent(platformScale) {
                Column(Modifier.width(160.dp)) {
                    OkouSkeletonBlock(Modifier.size(160.dp, 32.dp).testTag("block"))
                    OkouSkeletonLine(32.sp, Modifier.testTag("line"))
                    OkouMeasuredSkeletonLine(0.5f, rememberTextMeasurer())
                    Box(
                        Modifier.size(160.dp, 32.dp)
                            .background(OkouLightColors.fillHover)
                            .okouShimmer(OkouLightColors.tokens.background)
                            .testTag("modifier_shimmer"),
                    )
                }
            }

        val expectedSkeleton = OkouLightColors.tokens.skeleton
        compose.onNodeWithTag("line").assertHeightIsEqualTo(32.dp)
        val block = compose.onNodeWithTag("block")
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
        clock.assertSubscribers(0)
        assertEquals(expectedSkeleton, sampleCenter(block))

        // Dynamic toggle to animated motion subscribes all blocks and sweeps; toggling back stops.
        compose.withManualClock {
            stepSnapshot { motion.state.floatValue = 1f }
            clock.assertSubscribers(4)

            val shades =
                List(8) {
                    compose.mainClock.advanceTimeBy(OkouMotion.shimmerMillis / 8L)
                    sampleCenter(block)
                }
            assertTrue("Expected shimmer to vary across frames: $shades", shades.toSet().size > 1)

            stepSnapshot { platformScale.floatValue = 0f }
            clock.assertSubscribers(0)
            assertEquals(expectedSkeleton, sampleCenter(block))
        }
        compose.waitForIdle()
    }

    @Test
    fun windowCoordinatedSweepStaysClippedInsideRoundedCorners() {
        val backdrop = Color(0xFF102030)
        val platformScale = mutableFloatStateOf(1f)

        compose.withManualClock {
            compose.setOkouContent {
                CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                    Surface(color = backdrop) {
                        Row(horizontalArrangement = Arrangement.spacedBy(40.dp)) {
                            val modifier = Modifier.size(160.dp, 48.dp).testTag("left_block")
                            OkouSkeletonBlock(modifier, cornerRadius = 16.dp)
                            OkouSkeletonBlock(
                                Modifier.size(160.dp, 48.dp).testTag("right_block"),
                                cornerRadius = 16.dp,
                            )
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
                val diagnostic = "Rounded corner exterior must stay clean without a clip layer"
                assertEquals(diagnostic, backdrop, leftPixels[0, 0])
                leftShades += leftPixels[leftPixels.width / 2, leftPixels.height / 2]
                rightShades += rightPixels[rightPixels.width / 2, rightPixels.height / 2]
            }

            assertTrue("Left block did not shimmer: $leftShades", leftShades.toSet().size > 1)
            assertTrue("Right block did not shimmer: $rightShades", rightShades.toSet().size > 1)
            val leftPeak = leftShades.indices.maxBy { luminance(leftShades[it]) }
            val rightPeak = rightShades.indices.maxBy { luminance(rightShades[it]) }
            val message =
                "Expected left block (step $leftPeak) to peak before right block (step $rightPeak)"
            assertTrue(message, rightPeak > leftPeak)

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
    fun ancestorHorizontalScrollUpdatesWindowCoordinatedShimmerOrigin() {
        val platformScale = mutableFloatStateOf(1f)
        val scrollState = ScrollState(0)
        var scrollToAligned by mutableStateOf(false)

        compose.withManualClock {
            compose.setOkouContent {
                CompositionLocalProvider(LocalPlatformAnimationScale provides platformScale) {
                    LaunchedEffect(scrollToAligned) {
                        if (scrollToAligned) scrollState.scrollTo(300)
                    }
                    Column {
                        OkouSkeletonBlock(Modifier.size(120.dp, 32.dp).testTag("stationary_block"))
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

            stepSnapshot { scrollToAligned = true }
            compose.drawFrame()

            val stationary = compose.onNodeWithTag("stationary_block")
            val scrolled = compose.onNodeWithTag("scrolled_block")
            assertEquals(0.dp, scrolled.bounds().left)

            val stationaryShades = mutableListOf<Color>()
            val scrolledShades = mutableListOf<Color>()
            repeat(16) {
                compose.mainClock.advanceTimeBy(OkouMotion.shimmerMillis / 16L)
                stationaryShades += sampleCenter(stationary)
                scrolledShades += sampleCenter(scrolled)
            }

            val diagnostic = "Stationary block did not shimmer: $stationaryShades"
            assertTrue(diagnostic, stationaryShades.toSet().size > 1)
            val message = "Scrolled block did not shimmer: $scrolledShades"
            assertTrue(message, scrolledShades.toSet().size > 1)
            val stationaryPeak = stationaryShades.indices.maxBy { luminance(stationaryShades[it]) }
            val scrolledPeak = scrolledShades.indices.maxBy { luminance(scrolledShades[it]) }
            val reason =
                "Expected scrolled block (step $scrolledPeak) to stay in phase with stationary " +
                    "block (step $stationaryPeak)"
            assertTrue(reason, abs(scrolledPeak - stationaryPeak) <= 1)

            stepSnapshot { platformScale.floatValue = 0f }
        }
    }

    @Test
    fun hidingShimmerKeepsTheSpinnerInANestedThemeRunning() {
        var destinationLifecycle by mutableStateOf(Lifecycle.State.CREATED)
        var showSpinner by mutableStateOf(false)

        val clock = compose.setAnimationContent {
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
            if (showSpinner) OkouTheme(dark = true) { OkouRunningSpinner() }
        }

        compose.withManualClock {
            stepSnapshot { destinationLifecycle = Lifecycle.State.STARTED }
            clock.assertSubscribers(2)

            compose.mainClock.advanceTimeBy(OkouMotion.shimmerMillis / 4L)
            assertNotEquals(0L, clock.frameMillisState.longValue)

            stepSnapshot { showSpinner = true }
            clock.assertSubscribers(3)
            stepSnapshot { destinationLifecycle = Lifecycle.State.CREATED }
            clock.assertSubscribers(1)
            val frame = clock.frameMillisState.longValue
            compose.drawFrame()
            assertTrue("Spinner clock stopped", clock.frameMillisState.longValue > frame)

            stepSnapshot { showSpinner = false }
            clock.assertSubscribers(0)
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
}
