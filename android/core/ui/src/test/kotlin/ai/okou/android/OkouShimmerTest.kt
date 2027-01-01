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
import kotlin.time.TestTimeSource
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
    fun chatDrawsStaticAvatarBlocksBeforeShimmerWithoutResizing() = compose.withManualClock {
        val time = TestTimeSource()
        var avatars by mutableStateOf(true)
        val clock = compose.setAnimationContent {
            OkouChatSkeleton(
                contentDescription = "Loading chat",
                showReplyAvatars = avatars,
                shimmer = rememberContentPresentationSkeleton(remember { time.markNow() }),
            )
        }
        val chat = compose.onNodeWithContentDescription("Loading chat").assertIsDisplayed()
        val reserved = chat.getUnclippedBoundsInRoot()
        // The first 28 dp avatar follows the 40 dp bubble and 24 dp gap at mdpi.
        val avatar = chat.captureToImage().toPixelMap()[14, 78]
        assertEquals(OkouLightColors.tokens.skeleton, avatar)
        compose.advanceAndSettle(ContentReadFeedbackDelayMillis / 2)
        clock.assertSubscribers(0)
        compose.advanceAndSettle(ContentReadFeedbackDelayMillis / 2 + 48)
        assertTrue(clock.active.value)
        assertEquals(reserved, chat.getUnclippedBoundsInRoot())
        stepSnapshot { motion.state.floatValue = 0f }
        clock.assertSubscribers(0)
        stepSnapshot { avatars = false }
        assertEquals(reserved.bottom - 72.dp, chat.getUnclippedBoundsInRoot().bottom)
    }

    @Test
    fun onlyReadsThatReachRevealJoinTheShimmerClock() = compose.withManualClock {
        val time = TestTimeSource()
        var reading by mutableStateOf(true)
        var sibling by mutableStateOf(false)
        val clock = compose.setAnimationContent {
            Column {
                if (reading) {
                    val visible = rememberContentPresentationSkeleton(remember { time.markNow() })
                    OkouSkeletonGroup(visible) { modifier ->
                        Column(modifier.testTag("group")) {
                            OkouSkeletonBlock(Modifier.size(32.dp))
                            SettingsRowPlaceholder()
                        }
                    }
                }
                if (sibling) OkouSkeletonBlock(Modifier.size(32.dp))
            }
        }
        compose.advanceAndSettle(ContentReadFeedbackDelayMillis / 2)
        clock.assertSubscribers(0)
        stepSnapshot { reading = false }
        compose.advanceAndSettle(ContentReadFeedbackDelayMillis)
        clock.assertSubscribers(0)

        stepSnapshot {
            sibling = true
            reading = true
        }
        clock.assertSubscribers(1)
        val group = compose.onNodeWithTag("group")
        val reserved = group.getUnclippedBoundsInRoot()
        compose.advanceAndSettle(ContentReadFeedbackDelayMillis + 48)
        clock.assertSubscribers(4)
        assertEquals(reserved, group.getUnclippedBoundsInRoot())
        stepSnapshot { reading = false }
        clock.assertSubscribers(1)
        stepSnapshot { sibling = false }
        clock.assertSubscribers(0)
    }

    @Test
    fun revealedGroupStillHonorsLifecycleAndReducedMotion() {
        var visible by mutableStateOf(false)
        var maxState by mutableStateOf(Lifecycle.State.CREATED)
        val clock = compose.setAnimationContent {
            ScopedEntryLifecycleOwner(maxState) {
                OkouSkeletonGroup(visible) { modifier ->
                    OkouSkeletonBlock(modifier.size(32.dp))
                }
            }
        }
        compose.withManualClock {
            stepSnapshot { visible = true }
            clock.assertSubscribers(0)
            stepSnapshot { maxState = Lifecycle.State.STARTED }
            clock.assertSubscribers(1)
            stepSnapshot { visible = false }
            clock.assertSubscribers(0)
            stepSnapshot { visible = true }
            clock.assertSubscribers(1)
            stepSnapshot { motion.state.floatValue = 0f }
            clock.assertSubscribers(0)
            stepSnapshot { motion.state.floatValue = 1f }
            clock.assertSubscribers(1)
            stepSnapshot { maxState = Lifecycle.State.CREATED }
            clock.assertSubscribers(0)
        }
    }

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
