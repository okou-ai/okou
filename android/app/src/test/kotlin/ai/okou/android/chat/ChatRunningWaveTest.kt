package ai.okou.android.chat

import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.resolvePalette
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LongState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class ChatRunningWaveTest {
    private val scale = mutableFloatStateOf(0f)
    private val motion =
        object : MotionDurationScale {
            private var observing = false

            override val scaleFactor: Float
                get() {
                    if (!observing) {
                        // Android's first read publishes the initial system value.
                        scale.floatValue = 1f
                        observing = true
                    }
                    return scale.floatValue
                }
        }

    @get:Rule val compose = createComposeRule(effectContext = motion)

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun runningMarkContrastsWithOrdinaryAndSelectedRowsThroughoutTheCycle() {
        val frames =
            longArrayOf(
                STATIC_RUNNING_FRAME,
                0L,
                200_000_000L,
                400_000_000L,
                799_999_999L,
                800_000_000L,
                1_200_000_000L,
                1_599_999_999L,
                1_600_000_000L,
            )
        val paths = RunningWavePaths()
        for (palette in UserPreferencesColorTheme.entries) {
            for (dark in listOf(false, true)) {
                val colors = resolvePalette(palette, dark)
                for ((background, content) in
                    listOf(
                        colors.surface to colors.onSurface,
                        colors.secondaryContainer to colors.onSecondaryContainer,
                    )) {
                    for (frame in frames) {
                        val context = "$palette dark=$dark background=$background at ${frame}ns"
                        val pixels = render(frame, colors, background, paths)
                        assertMarkContrast(pixels, colors.primary, background, content, context)
                    }
                }
            }
        }
    }

    private fun assertMarkContrast(
        pixels: PixelMap,
        primary: Color,
        background: Color,
        content: Color,
        context: String,
    ) {
        // The hollow center stays background across every frame so it never reads as an unread dot.
        assertEquals("$context hollow center", background, pixels[32, 32])
        // At 4 px/dp, r=19 px lies inside the solid four-petal ring (14.5 px < r < 23.5 px) at
        // every angle.
        val petalSamples = listOf(pixels[51, 32], pixels[13, 32], pixels[32, 51], pixels[32, 13])
        for (sample in petalSamples) {
            assertEquals("$context solid petal body", primary, sample)
        }
        // Rest, hover and press layers cover both the mark and the row.
        for (alpha in listOf(0f, 0.08f, 0.10f)) {
            val layer = content.copy(alpha = alpha)
            val mark = layer.compositeOver(pixels[51, 32]).luminance()
            val row = layer.compositeOver(background).luminance()
            val ratio = (maxOf(mark, row) + 0.05f) / (minOf(mark, row) + 0.05f)
            assertTrue("$context layer=$alpha contrast=$ratio", ratio >= 3f)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun outerPetalsRotateByBeatWhileInnerOvalMorphsThroughCircleToOrthogonalOval() {
        val beat0Start = render(0L)
        val beat0Mid = render(400_000_000L)
        val beat1Start = render(800_000_000L)
        val beat1Mid = render(1_200_000_000L)
        val wrap = render(1_600_000_000L)

        // Outer four-petal tips sit on cardinal axes at beat rests (0°/90°/180°) and diagonals at
        // mid-beats (45°/135°).
        assertEquals(1f, beat0Start[60, 32].alpha, 0f)
        assertEquals(0f, beat0Start[52, 52].alpha, 0f)
        assertEquals(0f, beat0Mid[60, 32].alpha, 0f)
        assertEquals(1f, beat0Mid[52, 52].alpha, 0f)
        assertEquals(1f, beat1Start[60, 32].alpha, 0f)
        assertEquals(0f, beat1Start[52, 52].alpha, 0f)
        assertEquals(0f, beat1Mid[60, 32].alpha, 0f)
        assertEquals(1f, beat1Mid[52, 52].alpha, 0f)

        // Inner tilted oval (+24.59° from vertical):
        // Beat 0 start: major axis (36, 22)/(38, 20) is hollow; 90°-rotated minor axis
        // (41, 36)/(43, 38) is solid.
        assertEquals(0f, beat0Start[36, 22].alpha, 0f)
        assertEquals(0f, beat0Start[38, 20].alpha, 0f)
        assertEquals(1f, beat0Start[41, 36].alpha, 0f)
        assertEquals(1f, beat0Start[43, 38].alpha, 0f)

        // Mid-beat 0: pure circle (r = 12.1 px) — both axes hollow at 10.5 px and solid at 13.2 px.
        assertEquals(0f, beat0Mid[36, 22].alpha, 0f)
        assertEquals(0f, beat0Mid[41, 36].alpha, 0f)
        assertEquals(1f, beat0Mid[38, 20].alpha, 0f)
        assertEquals(1f, beat0Mid[43, 38].alpha, 0f)

        // Beat 1 start: 90°-orthogonal oval — original major axis is now solid, original minor axis
        // is hollow.
        assertEquals(1f, beat1Start[36, 22].alpha, 0f)
        assertEquals(1f, beat1Start[38, 20].alpha, 0f)
        assertEquals(0f, beat1Start[41, 36].alpha, 0f)
        assertEquals(0f, beat1Start[43, 38].alpha, 0f)

        // Mid-beat 1: returns through pure circle before wrapping cleanly back to beat 0 start.
        assertEquals(0f, beat1Mid[36, 22].alpha, 0f)
        assertEquals(0f, beat1Mid[41, 36].alpha, 0f)
        assertEquals(1f, beat1Mid[38, 20].alpha, 0f)
        assertEquals(1f, beat1Mid[43, 38].alpha, 0f)

        assertEquals(beat0Start[60, 32], wrap[60, 32])
        assertEquals(beat0Start[38, 20], wrap[38, 20])
        assertEquals(beat0Start[41, 36], wrap[41, 36])
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun reducedMotionKeepsTheStaticUprightOkouMarkStill() {
        val pixels = render(STATIC_RUNNING_FRAME)
        assertEquals(0f, pixels[32, 32].alpha, 0f)
        assertEquals(1f, pixels[60, 32].alpha, 0f)
        assertEquals(0f, pixels[52, 52].alpha, 0f)
        assertEquals(0f, pixels[38, 20].alpha, 0f)
        assertEquals(1f, pixels[41, 36].alpha, 0f)
    }

    private fun render(
        frame: Long,
        colors: ColorScheme = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false),
        background: Color = Color.Transparent,
        paths: RunningWavePaths = RunningWavePaths(),
    ): PixelMap {
        val bitmap = ImageBitmap(64, 64)
        CanvasDrawScope().draw(
            Density(4f),
            LayoutDirection.Ltr,
            Canvas(bitmap),
            Size(64f, 64f),
        ) {
            drawRect(background)
            drawRunningWave(colors, frame, row = 0, paths = paths)
        }
        return bitmap.toPixelMap()
    }

    @Test
    fun sharedFrameAdvancesOnlyForVisibleRunningRowsWithMotionEnabled() {
        lateinit var lifecycle: TestLifecycleOwner
        lateinit var frame: LongState
        compose.mainClock.autoAdvance = false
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
