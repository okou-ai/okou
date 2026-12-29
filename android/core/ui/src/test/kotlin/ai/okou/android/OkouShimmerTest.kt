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

    private fun stepSnapshot(update: () -> Unit) {
        compose.runOnIdle { Snapshot.withMutableSnapshot(update) }
        compose.drawFrame()
    }

    private fun sampleCenter(node: SemanticsNodeInteraction): Color {
        val pixels = node.captureToImage().toPixelMap()
        return pixels[pixels.width / 2, pixels.height / 2]
    }
}
