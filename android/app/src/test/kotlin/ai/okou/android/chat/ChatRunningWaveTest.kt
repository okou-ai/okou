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
import androidx.compose.ui.test.ComposeUiTestConfig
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
import kotlin.math.roundToInt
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

    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(motion))

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun chatListBreathingIndicatorContrastsWithOrdinaryAndSelectedRowsThroughoutTheCycle() {
        val frames =
            longArrayOf(
                STATIC_RUNNING_FRAME,
                0L,
                504_000_000L,
                864_000_000L,
                1_008_000_000L,
                1_200_000_000L,
                1_560_000_000L,
                2_040_000_000L,
                2_256_000_000L,
                2_280_000_000L,
                2_399_999_999L,
                2_400_000_000L,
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
                        val (sampleRadius, expectedAlpha) = expectedInnerRingSample(frame)
                        assertBreathingContrast(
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

    private fun expectedBreathEnvelope(u: Float): Float {
        val pi = PI.toFloat()
        val raw =
            if (u < 0.42f) {
                0.5f - 0.5f * cos((u / 0.42f).coerceIn(0f, 1f) * pi)
            } else {
                0.5f + 0.5f * cos(((u - 0.42f) / 0.58f).coerceIn(0f, 1f) * pi)
            }
        return raw.coerceIn(0f, 1f)
    }

    private fun expectedInnerRingSample(frame: Long): Pair<Int, Float> {
        if (frame == STATIC_RUNNING_FRAME) return (3.2f * 4f).roundToInt() to 1f
        val phase = runningWavePhase(frame, row = 0)
        val breath = expectedBreathEnvelope(phase)
        val radiusPx = ((2.95f + 0.80f * breath) * 4f).roundToInt()
        val alpha = 0.88f + 0.12f * breath
        return radiusPx to alpha
    }

    private fun assertBreathingContrast(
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
                assertEquals("$context peak breathing ring", primary, sample)
            }
        } else {
            val expected = primary.copy(alpha = expectedAlpha).compositeOver(background)
            for (sample in ringSamples) {
                assertColorClose("$context breathing ring", expected, sample)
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
    fun chatListBreathingRingExpandsAndEmitsExhaleRippleWithCleanRestAndWrap() {
        val trough = renderRipple(0L)
        val midInhale = renderRipple(504_000_000L)
        val rippleLaunch = renderRipple(864_000_000L)
        val inhalePeak = renderRipple(1_008_000_000L)
        val exhaleRipplePeak = renderRipple(1_560_000_000L)
        val lateExhale = renderRipple(2_040_000_000L)
        val rest = renderRipple(2_280_000_000L)
        val wrap = renderRipple(2_400_000_000L)

        // t=0 (u=0.0, inhale trough): hollow center, inner ring at r=11.8px (88% alpha), quiet
        // outer space with no exhale ripple.
        assertEquals(0f, trough[32, 32].alpha, 0f)
        assertEquals(0f, trough[38, 32].alpha, 0f)
        assertTrue(trough[44, 32].alpha in 0.86f..0.90f)
        assertEquals(0f, trough[50, 32].alpha, 0f)
        assertEquals(0f, trough[57, 32].alpha, 0f)

        // t=0.504s (u=0.21, mid-inhale): inner ring swells to r=13.4px (94% alpha), still no outer
        // ripple during inhale.
        assertEquals(0f, midInhale[32, 32].alpha, 0f)
        assertTrue(midInhale[45, 32].alpha in 0.92f..0.96f)
        assertEquals(0f, midInhale[52, 32].alpha, 0f)
        assertEquals(0f, midInhale[57, 32].alpha, 0f)

        // t=0.864s (u=0.36, exhale ripple launch): ripple starts at 0% alpha (no pop-in), inner
        // ring near peak (~99.4% alpha) at r=14.8px.
        assertEquals(0f, rippleLaunch[32, 32].alpha, 0f)
        assertTrue(rippleLaunch[47, 32].alpha >= 0.98f)
        assertEquals(0f, rippleLaunch[56, 32].alpha, 0f)

        // t=1.008s (u=0.42, inhale peak): inner ring reaches r=15.0px at full 100% opacity.
        assertEquals(0f, inhalePeak[32, 32].alpha, 0f)
        assertEquals(1f, inhalePeak[47, 32].alpha, 0f)
        assertEquals(1f, inhalePeak[17, 32].alpha, 0f)

        // t=1.560s (u=0.65, exhale ripple peak p=0.5): inner ring breathes back to r=13.9px (~96%
        // alpha), separated by a clean empty gap (r=20px) from the outer ripple peaking at 46%
        // alpha (r=24.9px).
        assertEquals(0f, exhaleRipplePeak[32, 32].alpha, 0f)
        assertTrue(exhaleRipplePeak[46, 32].alpha in 0.94f..0.98f)
        assertEquals(0f, exhaleRipplePeak[52, 32].alpha, 0f)
        assertTrue(exhaleRipplePeak[57, 32].alpha in 0.44f..0.48f)
        assertEquals(0f, exhaleRipplePeak[63, 32].alpha, 0f)

        // t=2.040s (u=0.85, late exhale): inner ring contracts to r=12.3px (~90% alpha) while the
        // outer ripple fades smoothly (~21.5% alpha) at r=28.9px without clipping the outer border.
        assertEquals(0f, lateExhale[32, 32].alpha, 0f)
        assertTrue(lateExhale[44, 32].alpha in 0.88f..0.92f)
        assertEquals(0f, lateExhale[52, 32].alpha, 0f)
        assertTrue(lateExhale[61, 32].alpha in 0.19f..0.24f)
        assertEquals(0f, lateExhale[63, 32].alpha, 0f)

        // t=2.280s (u=0.95, quiet rest): outer ripple completely gone, inner ring back near trough.
        assertEquals(0f, rest[32, 32].alpha, 0f)
        assertTrue(rest[44, 32].alpha in 0.86f..0.90f)
        assertEquals(0f, rest[52, 32].alpha, 0f)
        assertEquals(0f, rest[57, 32].alpha, 0f)
        assertEquals(0f, rest[61, 32].alpha, 0f)

        // Full 2.4s cycle wraps cleanly back to trough.
        for (x in listOf(32, 38, 44, 50, 57, 61)) {
            assertEquals("cycle wrap at x=$x", trough[x, 32], wrap[x, 32])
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
        assertEquals(1f, beat0Start[60, 32].alpha, 0f)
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
        assertEquals(1f, pixels[60, 32].alpha, 0f)
        assertEquals(0f, pixels[52, 52].alpha, 0f)
        assertEquals(0f, pixels[37, 21].alpha, 0f)
        assertEquals(1f, pixels[43, 37].alpha, 0f)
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
