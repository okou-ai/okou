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
    fun runningDotContrastsWithOrdinaryAndSelectedRowsThroughoutThePulse() {
        val frames =
            longArrayOf(
                STATIC_RUNNING_FRAME,
                0L,
                624_000_000L,
                1_080_000_000L,
                1_164_000_000L,
                // Previously failing frames near the easing endpoints.
                1_247_999_553L,
                1_247_999_680L,
                1_247_999_809L,
                1_248_000_000L,
                1_800_000_000L,
                2_399_999_617L,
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
                        val pixels = render(frame, colors, background)
                        assertEquals(context, colors.secondary, pixels[32, 32])
                        assertDotContrast(pixels, background, content, context)
                    }
                }
            }
        }
    }

    private fun assertDotContrast(
        pixels: PixelMap,
        background: Color,
        content: Color,
        context: String,
    ) {
        // At 4 px/dp the dot radius moves from 8 to 16 px. Allow for antialiasing at both edges.
        assertTrue(
            "$context missing gap",
            (40..50).any { pixels[it, 32] == background && pixels[it + 1, 32] == background },
        )
        // Rest, hover and press layers cover both the dot and the row.
        for (alpha in listOf(0f, 0.08f, 0.10f)) {
            val layer = content.copy(alpha = alpha)
            val dot = layer.compositeOver(pixels[32, 32]).luminance()
            val row = layer.compositeOver(background).luminance()
            val ratio = (maxOf(dot, row) + 0.05f) / (minOf(dot, row) + 0.05f)
            assertTrue("$context layer=$alpha contrast=$ratio", ratio >= 3f)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun ringGrowsWithTheDotThenExpandsAsTheDotShrinks() {
        fun frameAt(ms: Long, dotDiameterDp: Int): PixelMap {
            val pixels = render(ms * 1_000_000L)
            val edge = 32 + dotDiameterDp * 4 / 2
            assertEquals("inside dot at $ms ms", 1f, pixels[edge - 2, 32].alpha, 0f)
            assertEquals("outside dot at $ms ms", 0f, pixels[edge + 1, 32].alpha, 0f)
            return pixels
        }

        val start = frameAt(0, dotDiameterDp = 4)
        val rising = frameAt(624, dotDiameterDp = 6)
        val peak = frameAt(1248, dotDiameterDp = 8)
        val falling = frameAt(1824, dotDiameterDp = 6)

        // Sample both sides of the 2 dp stroke before and at the unread dot's diameter.
        assertEquals(0f, start[48, 32].alpha, 0f)
        assertEquals(0.4f, rising[49, 32].alpha, 1f / 255f)
        assertEquals(0.4f, rising[54, 32].alpha, 1f / 255f)
        assertTrue(render(1_080_000_000L)[55, 32].alpha > 0.7f)
        assertEquals(0.8f, peak[53, 32].alpha, 1f / 255f)
        assertEquals(0.8f, peak[58, 32].alpha, 1f / 255f)
        assertEquals(0f, peak[61, 32].alpha, 0f)
        assertEquals(0f, falling[53, 32].alpha, 0f)
        assertEquals(0.4f, falling[61, 32].alpha, 1f / 255f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun reducedMotionUsesASixDpCenterAndTwelveDpRing() {
        val pixels = render(STATIC_RUNNING_FRAME)
        assertEquals(0f, pixels[7, 32].alpha, 0f)
        assertEquals(0.75f, pixels[10, 32].alpha, 1f / 255f)
        assertEquals(0f, pixels[19, 32].alpha, 0f)
        assertEquals(1f, pixels[21, 32].alpha, 0f)
    }

    private fun render(
        frame: Long,
        colors: ColorScheme = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false),
        background: Color = Color.Transparent,
    ): PixelMap {
        val bitmap = ImageBitmap(64, 64)
        CanvasDrawScope().draw(
            Density(4f),
            LayoutDirection.Ltr,
            Canvas(bitmap),
            Size(64f, 64f),
        ) {
            drawRect(background)
            drawRunningWave(colors, frame, row = 0)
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
