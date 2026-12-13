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
import androidx.compose.ui.graphics.drawscope.DrawScope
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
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
    fun chatListRipplesContrastWithOrdinaryAndSelectedRowsThroughoutTheCycle() {
        val frames =
            longArrayOf(
                STATIC_RUNNING_FRAME,
                0L,
                220_000_000L,
                500_000_000L,
                550_000_000L,
                770_000_000L,
                1_099_999_999L,
                1_100_000_000L,
                1_600_000_000L,
                1_650_000_000L,
                2_199_999_999L,
                2_200_000_000L,
            )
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
                        val pixels = renderRipple(frame, colors, background)
                        val (sampleRadius, expectedAlpha) = strongestRippleSample(frame)
                        assertRippleContrast(
                            pixels,
                            sampleRadius,
                            expectedAlpha,
                            colors.primary,
                            background,
                            content,
                            context,
                        )
                    }
                }
            }
        }
    }

    private fun expectedRippleAlpha(u: Float): Float {
        val halfPi = (PI / 2.0).toFloat()
        return when {
            u < 0.35f -> sin((u / 0.35f).coerceIn(0f, 1f) * halfPi)
            u <= 0.58f -> 1f
            else -> cos(((u - 0.58f) / 0.42f).coerceIn(0f, 1f) * halfPi).coerceAtLeast(0f)
        }
    }

    private fun strongestRippleSample(frame: Long): Pair<Int, Float> {
        if (frame == STATIC_RUNNING_FRAME) return (3.2f * 4f).roundToInt() to 1f
        val phase = runningWavePhase(frame, row = 0)
        val u0 = if (phase >= 1f) phase - 1f else phase
        val u1 = (phase + 0.5f).let { if (it >= 1f) it - 1f else it }
        val a0 = expectedRippleAlpha(u0)
        val a1 = expectedRippleAlpha(u1)
        val (activeU, activeAlpha) = if (a0 >= a1) u0 to a0 else u1 to a1
        val ease = 1f - (1f - activeU).pow(1.35f)
        return ((1.9f + 5.5f * ease) * 4f).roundToInt() to activeAlpha
    }

    private fun assertRippleContrast(
        pixels: PixelMap,
        sampleRadius: Int,
        expectedAlpha: Float,
        primary: Color,
        background: Color,
        content: Color,
        context: String,
    ) {
        // The hollow center stays background across every frame so it never reads as an unread dot.
        assertEquals("$context hollow center", background, pixels[32, 32])
        // The rings stay inside the 16 x 16dp canvas without edge clipping.
        assertEquals("$context outer left edge", background, pixels[0, 32])
        assertEquals("$context outer right edge", background, pixels[63, 32])
        assertEquals("$context outer top edge", background, pixels[32, 0])
        assertEquals("$context outer bottom edge", background, pixels[32, 63])
        val ringSamples =
            listOf(
                pixels[32 + sampleRadius, 32],
                pixels[32 - sampleRadius, 32],
                pixels[32, 32 + sampleRadius],
                pixels[32, 32 - sampleRadius],
            )
        if (expectedAlpha == 1f) {
            for (sample in ringSamples) {
                assertEquals("$context active plateau ring", primary, sample)
            }
        } else {
            val expected = primary.copy(alpha = expectedAlpha).compositeOver(background)
            for (sample in ringSamples) {
                assertColorClose("$context active crossover ring", expected, sample)
            }
        }
        assertContrastWithStateLayers(pixels[32 + sampleRadius, 32], background, content, context)
    }

    private fun assertColorClose(message: String, expected: Color, actual: Color) {
        val tolerance = 2f / 255f
        assertTrue(
            "$message expected=$expected actual=$actual",
            abs(expected.red - actual.red) <= tolerance &&
                abs(expected.green - actual.green) <= tolerance &&
                abs(expected.blue - actual.blue) <= tolerance &&
                abs(expected.alpha - actual.alpha) <= tolerance,
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun chatListRipplesExpandWithClearRingGapAndWrapSmoothly() {
        val start = renderRipple(0L)
        val earlyRise = renderRipple(220_000_000L)
        val crossover = renderRipple(500_000_000L)
        val risePeak = renderRipple(770_000_000L)
        val half = renderRipple(1_100_000_000L)
        val secondCrossover = renderRipple(1_600_000_000L)
        val wrap = renderRipple(2_200_000_000L)

        // t=0: ring 0 launches transparently (0% alpha, no pop-in), ring 1 sits at r=21px (100%
        // alpha), with a strictly hollow center (r=0) and a clear empty gap at r=15px.
        assertEquals(0f, start[32, 32].alpha, 0f)
        assertEquals(0f, start[40, 32].alpha, 0f)
        assertEquals(0f, start[47, 32].alpha, 0f)
        assertEquals(1f, start[53, 32].alpha, 0f)

        // t=0.22s (u0=0.10, u1=0.60): ring 0 smoothly fades in (~43% alpha) at r=10.5px while
        // ring 1 holds near-full opacity (~99.7% alpha) at r=23.2px, separated by an empty gap.
        assertEquals(0f, earlyRise[32, 32].alpha, 0f)
        assertTrue(earlyRise[42, 32].alpha in 0.38f..0.48f)
        assertEquals(0f, earlyRise[50, 32].alpha, 0f)
        assertTrue(earlyRise[55, 32].alpha >= 0.95f)

        // t=0.50s (weakest handoff crossover, u0≈0.227, u1≈0.727): both rings sit above 80%
        // (~85.2% alpha) with a clean empty gap at r=20px.
        assertEquals(0f, crossover[32, 32].alpha, 0f)
        assertTrue(crossover[46, 32].alpha in 0.80f..0.90f)
        assertEquals(0f, crossover[52, 32].alpha, 0f)
        assertTrue(crossover[58, 32].alpha in 0.80f..0.90f)

        // t=0.77s (u0=0.35, u1=0.85): ring 0 reaches 100% plateau at r=17.3px while ring 1
        // decays smoothly (~53% alpha) at r=27.9px.
        assertEquals(0f, risePeak[32, 32].alpha, 0f)
        assertEquals(1f, risePeak[49, 32].alpha, 0f)
        assertEquals(0f, risePeak[55, 32].alpha, 0f)
        assertTrue(risePeak[60, 32].alpha in 0.48f..0.58f)

        // Half-cycle (1.1s) swaps the two staggered rings identically, and 2.2s wraps cleanly.
        for (x in listOf(32, 40, 46, 47, 52, 53, 58)) {
            assertEquals("half swap at x=$x", start[x, 32], half[x, 32])
            assertEquals("crossover swap at x=$x", crossover[x, 32], secondCrossover[x, 32])
            assertEquals("cycle wrap at x=$x", start[x, 32], wrap[x, 32])
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun reducedMotionShowsTwoStaticConcentricHollowRipplesInChatList() {
        val pixels = renderRipple(STATIC_RUNNING_FRAME)
        // Hollow center (no unread-like dot).
        assertEquals(0f, pixels[32, 32].alpha, 0f)
        // Inner static ring: r=3.2dp (12.8px) at full opacity on all four axes.
        assertEquals(1f, pixels[45, 32].alpha, 0f)
        assertEquals(1f, pixels[19, 32].alpha, 0f)
        assertEquals(1f, pixels[32, 45].alpha, 0f)
        assertEquals(1f, pixels[32, 19].alpha, 0f)
        // Clear gap between inner and outer rings (r=19px).
        assertEquals(0f, pixels[51, 32].alpha, 0f)
        // Outer static ring: r=6.1dp (24.4px) at 50% opacity, with clean outer margin.
        assertTrue(pixels[56, 32].alpha in 0.45f..0.55f)
        assertEquals(0f, pixels[63, 32].alpha, 0f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationRunningMarkContrastsAcrossPalettesThroughoutTheCycle() {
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
        val paths = ConversationRunningMarkPaths()
        for (palette in UserPreferencesColorTheme.entries) {
            for (dark in listOf(false, true)) {
                val colors = resolvePalette(palette, dark)
                for (frame in frames) {
                    val context = "$palette dark=$dark conversation mark at ${frame}ns"
                    val pixels = renderConversationMark(frame, colors, colors.surface, paths)
                    assertEquals("$context hollow center", colors.surface, pixels[32, 32])
                    // At 4 px/dp, r=19 px lies inside the solid four-petal ring at every angle.
                    val petalSamples =
                        listOf(pixels[51, 32], pixels[13, 32], pixels[32, 51], pixels[32, 13])
                    for (sample in petalSamples) {
                        assertEquals("$context solid petal body", colors.primary, sample)
                    }
                    assertContrastWithStateLayers(
                        pixels[51, 32],
                        colors.surface,
                        colors.onSurface,
                        context,
                    )
                }
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationOuterPetalsRotateByBeatWhileInnerOvalMorphsThroughCircleToOrthogonalOval() {
        val beat0Start = renderConversationMark(0L)
        val beat0Mid = renderConversationMark(400_000_000L)
        val beat1Start = renderConversationMark(800_000_000L)
        val beat1Mid = renderConversationMark(1_200_000_000L)
        val wrap = renderConversationMark(1_600_000_000L)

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
    fun conversationReducedMotionKeepsTheStaticUprightOkouMarkStill() {
        val pixels = renderConversationMark(STATIC_RUNNING_FRAME)
        assertEquals(0f, pixels[32, 32].alpha, 0f)
        assertEquals(1f, pixels[60, 32].alpha, 0f)
        assertEquals(0f, pixels[52, 52].alpha, 0f)
        assertEquals(0f, pixels[38, 20].alpha, 0f)
        assertEquals(1f, pixels[41, 36].alpha, 0f)
    }

    private fun assertContrastWithStateLayers(
        sample: Color,
        background: Color,
        content: Color,
        context: String,
    ) {
        // Rest, hover and press layers cover both the indicator and the row.
        for (alpha in listOf(0f, 0.08f, 0.10f)) {
            val layer = content.copy(alpha = alpha)
            val mark = layer.compositeOver(sample).luminance()
            val row = layer.compositeOver(background).luminance()
            val ratio = (maxOf(mark, row) + 0.05f) / (minOf(mark, row) + 0.05f)
            assertTrue("$context layer=$alpha contrast=$ratio", ratio >= 3f)
        }
    }

    private fun renderRipple(
        frame: Long,
        colors: ColorScheme = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false),
        background: Color = Color.Transparent,
    ): PixelMap = renderIndicator(background) { drawRunningWave(colors, frame, row = 0) }

    private fun renderConversationMark(
        frame: Long,
        colors: ColorScheme = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false),
        background: Color = Color.Transparent,
        paths: ConversationRunningMarkPaths = ConversationRunningMarkPaths(),
    ): PixelMap =
        renderIndicator(background) { drawConversationRunningMark(colors, frame, paths = paths) }

    private fun renderIndicator(background: Color, draw: DrawScope.() -> Unit): PixelMap {
        val bitmap = ImageBitmap(64, 64)
        CanvasDrawScope().draw(
            Density(4f),
            LayoutDirection.Ltr,
            Canvas(bitmap),
            Size(64f, 64f),
        ) {
            drawRect(background)
            draw()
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
