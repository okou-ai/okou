package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.runWithManualClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChatRunningWaveTest {
    private val defaultColors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun runningDotPulsesWithAnOuterRingButReducedMotionKeepsOnlyTheDot() {
        val rest = renderRipple(0L)
        val pulse = renderRipple(1_440_000_000L)
        val still = renderRipple(STATIC_RUNNING_FRAME)
        assertTrue(rest[32, 32].alpha > 0f)
        assertTrue(pulse[32, 32].alpha > rest[32, 32].alpha)
        fun hasRing(frame: PixelMap): Boolean {
            val y = frame.height / 2
            val gap =
                (frame.width / 2 until frame.width).firstOrNull { frame[it, y].alpha == 0f }
                    ?: return false
            return (gap + 1 until frame.width).any { frame[it, y].alpha > 0f }
        }
        assertFalse(hasRing(rest))
        assertTrue(hasRing(pulse))
        assertTrue(still[32, 32].alpha > 0f)
        assertFalse(hasRing(still))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationMarkRotatesAroundAnOpenCenterAndHoldsUprightWithReducedMotion() {
        val upright = renderConversationMark(0L)
        val rotated = renderConversationMark(400_000_000L)
        val still = renderConversationMark(STATIC_RUNNING_FRAME)
        for (frame in listOf(upright, rotated, still)) assertEquals(0f, frame[32, 32].alpha, 0f)
        for (frame in listOf(upright, still)) {
            assertEquals(defaultColors.primary, frame[60, 32])
            assertEquals(0f, frame[52, 52].alpha, 0f)
        }
        assertEquals(0f, rotated[60, 32].alpha, 0f)
        assertEquals(1f, rotated[52, 52].alpha, 0f)
    }

    @Test
    fun waveRowsTrailByTwoHundredMillisecondsAndWrapEveryTwelveRows() {
        val time = 1_200_000_000L
        assertEquals(runningWavePhase(time, 0), runningWavePhase(time + 200_000_000L, 1), 0f)
        assertEquals(runningWavePhase(time, 0), runningWavePhase(time, 12), 0f)
        assertEquals(runningWavePhase(time, 0), runningWavePhase(time + 2_400_000_000L, 0), 0f)
        assertEquals(11f / 12f, runningWavePhase(0, 1), 0.00001f)
    }

    private fun renderRipple(frame: Long): PixelMap = renderIndicator {
        drawRunningWave(defaultColors, frame, row = 0)
    }

    private fun renderConversationMark(frame: Long): PixelMap = renderIndicator {
        drawConversationRunningMark(defaultColors, frame, paths = ConversationRunningMarkPaths())
    }

    private fun renderIndicator(draw: DrawScope.() -> Unit): PixelMap {
        val bitmap = ImageBitmap(64, 64)
        CanvasDrawScope().draw(Density(4f), LayoutDirection.Ltr, Canvas(bitmap), Size(64f, 64f)) {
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

    private lateinit var frame: LongState

    @Composable
    private fun RunningRows(idleFirst: Boolean) {
        val list = rememberLazyListState()
        frame = rememberRunningWaveFrame(list, setOf("running"))
        LazyColumn(Modifier.height(52.dp).testTag("list"), state = list) {
            if (idleFirst) item(key = "idle") { Spacer(Modifier.height(52.dp)) }
            item(key = "running") { Spacer(Modifier.height(52.dp)) }
        }
    }

    private fun sample(): Long {
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(80)
        return compose.runOnIdle { frame.longValue }
    }

    @Test
    fun sharedFrameAdvancesOnlyForVisibleRunningRowsWithMotionEnabled() {
        compose.runWithManualClock {
            lateinit var lifecycle: TestLifecycleOwner
            compose.setContent {
                lifecycle = remember { TestLifecycleOwner(Lifecycle.State.STARTED) }
                CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                    RunningRows(idleFirst = true)
                }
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
    fun sharedFramePausesWhenDestinationIsNotInteractiveAndResumesOnReturn() {
        compose.runWithManualClock {
            var interactive by mutableStateOf(true)
            compose.setContent {
                val lifecycle = remember { TestLifecycleOwner(Lifecycle.State.STARTED) }
                CompositionLocalProvider(
                    LocalLifecycleOwner provides lifecycle,
                    LocalDestinationInteractive provides interactive,
                ) {
                    RunningRows(idleFirst = false)
                }
            }

            fun nextFrame(): Long {
                compose.mainClock.advanceTimeByFrame()
                return compose.runOnIdle { frame.longValue }
            }

            val activeFrame = sample()
            val diagnostic = "expected active frame while interactive, got $activeFrame"
            assertTrue(diagnostic, activeFrame >= 0)

            // Every vsync advances the shared clock without a frame-rate cap.
            val firstFrame = nextFrame()
            val message = "expected frame 1 to advance: $activeFrame -> $firstFrame"
            assertTrue(message, firstFrame > activeFrame)
            val secondFrame = nextFrame()
            val failureMessage = "expected frame 2 to advance: $firstFrame -> $secondFrame"
            assertTrue(failureMessage, secondFrame > firstFrame)

            // Losing interactivity (back-stacked underlay) pauses the clock without snapping to
            // static mid-transition once the recomposition frame applies the change.
            compose.runOnIdle { Snapshot.withMutableSnapshot { interactive = false } }
            val pausedFrame = nextFrame()
            val reason = "expected paused frame >= active ($secondFrame), got $pausedFrame"
            assertTrue(reason, pausedFrame >= secondFrame)
            assertEquals(pausedFrame, sample())
            assertEquals(pausedFrame, sample())

            // Returning to foreground resumes advancing immediately.
            compose.runOnIdle { Snapshot.withMutableSnapshot { interactive = true } }
            assertTrue(sample() > pausedFrame)

            // Reduced motion still resets to static even while paused on a back-stacked underlay.
            compose.runOnIdle { Snapshot.withMutableSnapshot { interactive = false } }
            nextFrame()
            compose.runOnIdle { Snapshot.withMutableSnapshot { scale.floatValue = 0f } }
            assertEquals(STATIC_RUNNING_FRAME, sample())
        }
    }
}
