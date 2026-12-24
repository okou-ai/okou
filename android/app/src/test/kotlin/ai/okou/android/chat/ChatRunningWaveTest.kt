package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.runWithManualClock
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val ALPHA_TOLERANCE = 0.01f

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatRunningWaveTest {
    private val defaultColors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)

    private fun assertPrimaryRgb(pixel: Color) {
        assertEquals(defaultColors.primary.red, pixel.red, 0.02f)
        assertEquals(defaultColors.primary.green, pixel.green, 0.02f)
        assertEquals(defaultColors.primary.blue, pixel.blue, 0.02f)
    }

    private fun assertDot(pixel: Color, alpha: Float) {
        assertEquals(alpha, pixel.alpha, ALPHA_TOLERANCE)
        assertPrimaryRgb(pixel)
    }

    // The list glyph is iOS `OkouRunningIndicator` (14 dp, 56 px here): a dot of radius 18 px at
    // 1x, breathing between 0.64x at 34 % and 0.88x at 52 %, and a 1 dp ring that fades in at 45 %
    // of the 2.4 s cycle, then spreads from 0.8x of 20 px while it fades out.
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun chatListDotBreathesAndItsRingSpreadsOncePerSharedCycle() {
        val rest = renderRipple(0L)
        val midInhale = renderRipple(624_000_000L)
        val earlyRing = renderRipple(1_440_000_000L)
        val lateRing = renderRipple(1_824_000_000L)
        val cycleEnd = renderRipple(2_376_000_000L)
        val wrap = renderRipple(2_400_000_000L)

        // t=0 (rest): a 0.64x dot (r=11.5px) at 34 %, and no ring.
        assertDot(rest[32, 32], 0.34f)
        assertDot(rest[41, 32], 0.34f)
        assertEquals(0f, rest[45, 32].alpha, 0f)
        assertEquals(0f, rest[52, 32].alpha, 0f)

        // t=0.624s (u=0.26): halfway in, the dot is 0.76x (r=13.7px) at 43 %; no ring yet.
        assertDot(midInhale[32, 32], 0.43f)
        assertDot(midInhale[44, 32], 0.43f)
        assertEquals(0f, midInhale[47, 32].alpha, 0f)
        assertEquals(0f, midInhale[52, 32].alpha, 0f)

        // t=1.44s (u=0.60): the dot eases back from its peak (r=15.6px, 51 %), and a clear gap
        // parts it from the ring spreading at r=20.6px and 24 %.
        assertDot(earlyRing[32, 32], 0.51f)
        assertEquals(0f, earlyRing[49, 32].alpha, 0f)
        assertDot(earlyRing[52, 32], 0.24f)
        assertEquals(0f, earlyRing[56, 32].alpha, 0f)

        // t=1.824s (u=0.76): the ring has spread to r=27.4px and faded to 8.5 % inside the slot.
        assertDot(lateRing[32, 32], 0.43f)
        assertEquals(0f, lateRing[51, 32].alpha, 0f)
        assertEquals(0.085f, lateRing[59, 32].alpha, ALPHA_TOLERANCE)
        assertEquals(0f, lateRing[63, 32].alpha, 0f)

        // t=2.376s (u=0.99): the dot is back at rest and the ring has faded away.
        assertDot(cycleEnd[32, 32], 0.34f)
        assertEquals(0f, cycleEnd[45, 32].alpha, 0f)
        assertEquals(0f, cycleEnd[61, 32].alpha, 0f)

        // The 2.4 s cycle wraps cleanly, and each row trails the one above by 1/12 of it.
        val trailing = renderRipple(200_000_000L, row = 1)
        for (x in listOf(32, 41, 45, 52, 59)) {
            assertEquals("cycle wrap at x=$x", rest[x, 32], wrap[x, 32])
            assertEquals("next row at x=$x", rest[x, 32], trailing[x, 32])
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun reducedMotionHoldsTheDotStillWithoutARingInChatList() {
        val pixels = renderRipple(STATIC_RUNNING_FRAME)
        // A still 0.76x dot (r=13.7px) at 50 % on all four axes.
        assertDot(pixels[32, 32], 0.5f)
        assertDot(pixels[44, 32], 0.5f)
        assertDot(pixels[19, 32], 0.5f)
        assertDot(pixels[32, 44], 0.5f)
        assertDot(pixels[32, 19], 0.5f)
        // No ring around it.
        for (x in listOf(47, 52, 56, 59, 63)) assertEquals(0f, pixels[x, 32].alpha, 0f)
        // Every row holds the same still frame.
        val lowerRow = renderRipple(STATIC_RUNNING_FRAME, row = 5)
        for (x in listOf(32, 44, 47, 59)) assertEquals(pixels[x, 32], lowerRow[x, 32])
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationOuterPetalsRotateByBeatWhileInnerOvalContractsToShortAxisCircleWithoutSwapping() {
        val beat0Start = renderConversationMark(0L)
        val beat0Contracting = renderConversationMark(320_000_000L)
        val beat0Mid = renderConversationMark(400_000_000L)
        val beat0Expanding = renderConversationMark(480_000_000L)
        val beat1Start = renderConversationMark(800_000_000L)
        val beat1Mid = renderConversationMark(1_200_000_000L)
        val wrap = renderConversationMark(1_600_000_000L)

        // Outer four-petal tips sit on cardinal axes at beat rests (0°/90°/180°) and diagonals at
        // mid-beats (45°/135°).
        assertEquals(defaultColors.primary, beat0Start[60, 32])
        assertEquals(0f, beat0Start[52, 52].alpha, 0f)
        assertEquals(0f, beat0Mid[60, 32].alpha, 0f)
        assertEquals(1f, beat0Mid[52, 52].alpha, 0f)
        assertEquals(1f, beat1Start[60, 32].alpha, 0f)
        assertEquals(0f, beat1Start[52, 52].alpha, 0f)
        assertEquals(0f, beat1Mid[60, 32].alpha, 0f)
        assertEquals(1f, beat1Mid[52, 52].alpha, 0f)

        // Inner cutout stays tilted at +24.59° with a constant 0.320R (9.75 px at 4 px/dp) minor
        // semi-axis and a major semi-axis that contracts from 0.475R (14.48 px) to 0.320R at each
        // mid-beat without swapping axes.
        // Probes:
        // - Inside short-axis circle (r = 7.62 px): (35, 25) major, (39, 35) minor -> always
        // hollow.
        // - Between circle and rest major (r = 12.08 px): (37, 21) major -> hollow at beat rests,
        //   solid at mid-beats; (43, 37) minor -> always solid (minor axis never swells or swaps).
        // - Outside rest major (r = 16.55 px): (39, 17) major -> always solid.
        for (frame in
            listOf(beat0Start, beat0Contracting, beat0Mid, beat0Expanding, beat1Start, beat1Mid)) {
            assertEquals(0f, frame[35, 25].alpha, 0f)
            assertEquals(0f, frame[39, 35].alpha, 0f)
            assertEquals(1f, frame[43, 37].alpha, 0f)
            assertEquals(1f, frame[39, 17].alpha, 0f)
        }

        // Beat boundaries (0ms, 800ms, 1600ms) all retain the upright +24.59° 0.475R × 0.320R oval.
        assertEquals(0f, beat0Start[37, 21].alpha, 0f)
        assertEquals(0f, beat1Start[37, 21].alpha, 0f)
        assertEquals(0f, wrap[37, 21].alpha, 0f)

        // Both beat midpoints (400ms, 1200ms) contract the major axis to the 0.320R circle.
        assertEquals(1f, beat0Mid[37, 21].alpha, 0f)
        assertEquals(1f, beat1Mid[37, 21].alpha, 0f)

        // Center-cutout area shrinks monotonically to the short-axis circle and mirrors cleanly
        // across mid-beat and across both beats.
        val restHollow = countCenterHollowPixels(beat0Start)
        val contractingHollow = countCenterHollowPixels(beat0Contracting)
        val mid0Hollow = countCenterHollowPixels(beat0Mid)
        val expandingHollow = countCenterHollowPixels(beat0Expanding)
        val beat1Hollow = countCenterHollowPixels(beat1Start)
        val mid1Hollow = countCenterHollowPixels(beat1Mid)
        assertEquals(restHollow, beat1Hollow)
        assertEquals(restHollow, countCenterHollowPixels(wrap))
        assertEquals(mid0Hollow, mid1Hollow)
        assertEquals(contractingHollow, expandingHollow)
        assertTrue(
            "expected short-axis circle ($mid0Hollow) < contracting ($contractingHollow) < rest ($restHollow)",
            mid0Hollow < contractingHollow && contractingHollow < restHollow,
        )

        // Full 1.6s (180°) cycle wraps identically back to beat 0 start.
        assertEquals(beat0Start[60, 32], wrap[60, 32])
        assertEquals(beat0Start[37, 21], wrap[37, 21])
        assertEquals(beat0Start[43, 37], wrap[43, 37])
    }

    private fun countCenterHollowPixels(pixels: PixelMap): Int {
        var count = 0
        // Outer cleft sits at r ≈ 23.6 px; x/y in 17..47 (max r ≈ 21.2 px) isolates the inner
        // cutout.
        for (y in 17..47) {
            for (x in 17..47) {
                if (pixels[x, y].alpha < 0.5f) count++
            }
        }
        return count
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationReducedMotionKeepsTheStaticUprightOkouMarkStill() {
        val pixels = renderConversationMark(STATIC_RUNNING_FRAME)
        assertEquals(0f, pixels[32, 32].alpha, 0f)
        assertEquals(defaultColors.primary, pixels[60, 32])
        assertEquals(0f, pixels[52, 52].alpha, 0f)
        assertEquals(0f, pixels[37, 21].alpha, 0f)
        assertEquals(1f, pixels[43, 37].alpha, 0f)
    }

    private fun renderRipple(frame: Long, row: Int = 0): PixelMap = renderIndicator {
        drawRunningWave(defaultColors, frame, row)
    }

    private fun renderConversationMark(frame: Long): PixelMap = renderIndicator {
        drawConversationRunningMark(defaultColors, frame, paths = ConversationRunningMarkPaths())
    }

    private fun renderIndicator(draw: DrawScope.() -> Unit): PixelMap {
        val bitmap = ImageBitmap(64, 64)
        CanvasDrawScope().draw(
            Density(4f),
            LayoutDirection.Ltr,
            Canvas(bitmap),
            Size(64f, 64f),
        ) {
            drawRect(Color.Transparent)
            draw()
        }
        return bitmap.toPixelMap()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatRunningWaveComposeTest {
    private val scale = mutableFloatStateOf(0f)
    private val motion = InitialSystemScale(scale, 1f)

    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(motion))

    @Test
    fun sharedFrameAdvancesOnlyForVisibleRunningRowsWithMotionEnabled() {
        compose.runWithManualClock {
            lateinit var lifecycle: TestLifecycleOwner
            lateinit var frame: LongState
            compose.setContent {
                lifecycle = remember { TestLifecycleOwner(Lifecycle.State.STARTED) }
                CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                    val list = rememberLazyListState()
                    frame = rememberRunningWaveFrame(list, setOf("running"))
                    LazyColumn(Modifier.height(52.dp).testTag("list"), state = list) {
                        item(key = "idle") { Spacer(Modifier.height(52.dp)) }
                        item(key = "running") { Spacer(Modifier.height(52.dp)) }
                    }
                }
            }

            fun sample(): Long {
                compose.waitForIdle()
                compose.mainClock.advanceTimeBy(80)
                return compose.runOnIdle { frame.longValue }
            }

            assertEquals(STATIC_RUNNING_FRAME, sample())
            compose.onNodeWithTag("list").performScrollToIndex(1)
            val firstFrame = sample()
            assertTrue(firstFrame >= 0)
            assertTrue(sample() > firstFrame)

            compose.runOnIdle { Snapshot.withMutableSnapshot { scale.floatValue = 0f } }
            assertEquals(STATIC_RUNNING_FRAME, sample())
            compose.runOnIdle { Snapshot.withMutableSnapshot { scale.floatValue = 1f } }
            assertTrue(sample() > firstFrame)

            compose.runOnIdle { lifecycle.currentState = Lifecycle.State.CREATED }
            assertEquals(STATIC_RUNNING_FRAME, sample())
            compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
            assertTrue(sample() > firstFrame)

            compose.onNodeWithTag("list").performScrollToIndex(0)
            assertEquals(STATIC_RUNNING_FRAME, sample())
        }
    }

    @Test
    fun sharedFrameThrottlesRapidVsyncsToThirtyFps() {
        compose.runWithManualClock {
            lateinit var frame: LongState
            compose.setContent {
                val lifecycle = remember { TestLifecycleOwner(Lifecycle.State.STARTED) }
                CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                    val list = rememberLazyListState()
                    frame = rememberRunningWaveFrame(list, setOf("running"))
                    LazyColumn(Modifier.height(52.dp).testTag("list"), state = list) {
                        item(key = "running") { Spacer(Modifier.height(52.dp)) }
                    }
                }
            }

            compose.waitForIdle()
            var published = compose.runOnIdle { frame.longValue }
            var observedPublish = false
            var attempts = 0
            while (attempts < 4) {
                compose.mainClock.advanceTimeByFrame()
                val candidate = compose.runOnIdle { frame.longValue }
                if (candidate >= 0 && candidate != published) {
                    published = candidate
                    observedPublish = true
                    break
                }
                attempts++
            }
            assertTrue(
                "expected a fresh published frame, got $published",
                observedPublish && published >= 0,
            )

            // A single 16 ms vsync falls under the 30 ms (~30 fps) threshold and must not publish.
            compose.mainClock.advanceTimeByFrame()
            assertEquals(published, compose.runOnIdle { frame.longValue })

            // The second 16 ms vsync reaches 32 ms elapsed and publishes the next frame.
            compose.mainClock.advanceTimeByFrame()
            val next = compose.runOnIdle { frame.longValue }
            assertTrue(
                "expected throttled publish after >= 30 ms, published=$published next=$next",
                next - published >= 30_000_000L,
            )
        }
    }

    @Test
    fun sharedFramePausesWhenDestinationIsNotInteractiveAndResumesOnReturn() {
        compose.runWithManualClock {
            var interactive by mutableStateOf(true)
            lateinit var frame: LongState
            compose.setContent {
                val lifecycle = remember { TestLifecycleOwner(Lifecycle.State.STARTED) }
                CompositionLocalProvider(
                    LocalLifecycleOwner provides lifecycle,
                    LocalDestinationInteractive provides interactive,
                ) {
                    val list = rememberLazyListState()
                    frame = rememberRunningWaveFrame(list, setOf("running"))
                    LazyColumn(Modifier.height(52.dp).testTag("list"), state = list) {
                        item(key = "running") { Spacer(Modifier.height(52.dp)) }
                    }
                }
            }

            fun sample(): Long {
                compose.waitForIdle()
                compose.mainClock.advanceTimeBy(80)
                return compose.runOnIdle { frame.longValue }
            }

            val activeFrame = sample()
            assertTrue(
                "expected active frame while interactive, got $activeFrame",
                activeFrame >= 0,
            )

            // Losing interactivity (back-stacked underlay) pauses the clock without snapping to
            // static mid-transition.
            compose.runOnIdle { interactive = false }
            val pausedFrame = compose.runOnIdle { frame.longValue }
            assertTrue(
                "expected paused frame >= active ($activeFrame), got $pausedFrame",
                pausedFrame >= activeFrame,
            )
            assertEquals(pausedFrame, sample())
            assertEquals(pausedFrame, sample())

            // Returning to foreground resumes advancing immediately.
            compose.runOnIdle { interactive = true }
            assertTrue(sample() > pausedFrame)

            // Reduced motion still resets to static even while paused on a back-stacked underlay.
            compose.runOnIdle { interactive = false }
            compose.runOnIdle { Snapshot.withMutableSnapshot { scale.floatValue = 0f } }
            assertEquals(STATIC_RUNNING_FRAME, sample())
        }
    }
}
