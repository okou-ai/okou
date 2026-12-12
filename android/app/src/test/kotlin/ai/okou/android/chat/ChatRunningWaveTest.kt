package ai.okou.android.chat

import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.resolvePalette
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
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
                        assertDotContrast(
                            render(frame, colors.primary, background),
                            background,
                            content,
                            "$palette dark=$dark background=$background at ${frame}ns",
                        )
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
        // At 4 px/dp, 18 px falls between the largest dot and the innermost ring.
        val gap = pixels[50, 32]
        assertEquals(context, background, gap)
        // Rest, hover and press layers cover both the dot and the row.
        for (alpha in listOf(0f, 0.08f, 0.10f)) {
            val layer = content.copy(alpha = alpha)
            val dot = layer.compositeOver(pixels[32, 32]).luminance()
            val row = layer.compositeOver(gap).luminance()
            val ratio = (maxOf(dot, row) + 0.05f) / (minOf(dot, row) + 0.05f)
            assertTrue("$context layer=$alpha contrast=$ratio", ratio >= 3f)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun dotGrowsThenShrinksAsTheRingExpandsAndFades() {
        val start = render(0L)
        val peak = render(1_248_000_000L)
        val falling = render(1_900_000_000L)
        assertEquals(0f, start[46, 32].alpha, 0f)
        assertEquals(1f, peak[46, 32].alpha, 0f)
        assertEquals(0f, falling[46, 32].alpha, 0f)
        assertEquals(0.34f, peak[54, 32].alpha, 1f / 255f)
        assertEquals(0f, falling[54, 32].alpha, 0f)
        assertTrue(falling[61, 32].alpha in 0.01f..0.33f)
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
        color: Color = Color.Black,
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
            drawRunningWave(color, frame, row = 0)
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
