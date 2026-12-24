package ai.okou.android.chat

import ai.okou.android.pixels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-xxxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationThinkingMarkTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun staticAndNullFramesRenderIdenticalMaskedTexturedOrangeMark() {
        val staticFrame = mutableLongStateOf(STATIC_RUNNING_FRAME)
        compose.setContent {
            Row {
                Box(Modifier.background(Color.Black).testTag("null-frame")) {
                    ConversationThinkingMark(frame = null)
                }
                Box(Modifier.background(Color.Black).testTag("static-frame")) {
                    ConversationThinkingMark(frame = staticFrame)
                }
            }
        }

        val nullPixels = capturePixels("null-frame")
        val staticPixels = capturePixels("static-frame")
        assertEquals(64, staticPixels.width)
        assertEquals(64, staticPixels.height)
        assertTrue(nullPixels.buffer.contentEquals(staticPixels.buffer))
        assertMaskedCutoutAndCorners(staticPixels)

        val petals = petalPixels(staticPixels)
        assertTrue(
            "expected orange mark pixels on cardinal petals",
            petals.all { it.red > 0.9f && it.green in 0.3f..0.75f && it.blue < 0.25f },
        )
        val distinctColors = distinctMarkColors(staticPixels)
        assertTrue(
            "expected texture variation across the mark, found $distinctColors distinct colors",
            distinctColors > 2,
        )
    }

    @Test
    fun paletteCycleTransitionsWrapCleanlyWithoutRecomposing() {
        val frame = mutableLongStateOf(0L)
        var compositions = 0
        compose.setContent {
            SideEffect { compositions++ }
            Box(Modifier.background(Color.Black).testTag("mark")) {
                ConversationThinkingMark(frame = frame)
            }
        }

        val orange = capturePixels("mark")
        assertEquals(1, compositions)
        assertMaskedCutoutAndCorners(orange)
        assertTrue(petalPixels(orange).all { it.red > it.blue + 0.5f })

        val blended = renderAt(frame, 1_720_000_000L)
        assertFalse(orange.buffer.contentEquals(blended.buffer))

        val blue = renderAt(frame, 4_000_000_000L)
        assertMaskedCutoutAndCorners(blue)
        assertTrue(
            "expected blue palette at 4.0 s",
            petalPixels(blue).all { it.blue > it.red + 0.2f },
        )

        val teal = renderAt(frame, 6_000_000_000L)
        assertMaskedCutoutAndCorners(teal)
        assertTrue(
            "expected teal/lime palette at 6.0 s",
            petalPixels(teal).all { it.green > it.red },
        )

        val wrapped = renderAt(frame, 56_000_000_000L)
        assertTrue(orange.buffer.contentEquals(wrapped.buffer))
        assertEquals(1, compositions)
    }

    @Test
    fun sweepBrightensOnlyInsideTheMarkSilhouetteAtMatchingPaletteAndBreath() {
        val frame = mutableLongStateOf(49_000_000_000L)
        compose.setContent {
            Box(Modifier.background(Color.Black).testTag("mark")) {
                ConversationThinkingMark(frame = frame)
            }
        }

        // t = 49.0 s (phase = 0.50, sweep = 0.75) and t = 1.4 s (phase = 0.70, sweep = 0.25) share
        // palette index 0 hold (blend = 0) and peak breath (1.0), isolating the early sweep pass.
        val unsweptEarly = capturePixels("mark")
        val sweptEarly = renderAt(frame, 1_400_000_000L)
        val earlyCenterX = assertSweepHighlight(unsweptEarly, sweptEarly)

        // t = 26.95 s (sweep = 0.8125) and t = 18.55 s (sweep = 0.3125) share palette index 1 hold
        // (blend = 0) and halfCycles = 1.25, isolating the later right-side sweep pass.
        val unsweptLate = renderAt(frame, 26_950_000_000L)
        val sweptLate = renderAt(frame, 18_550_000_000L)
        val lateCenterX = assertSweepHighlight(unsweptLate, sweptLate)
        assertTrue(
            "expected sweep highlight to move right, early=$earlyCenterX late=$lateCenterX",
            lateCenterX > earlyCenterX + 8.0,
        )
    }

    @Test
    fun zeroSizeLayoutRendersWithoutThrowing() {
        val frame = mutableLongStateOf(1_400_000_000L)
        compose.setContent {
            ConversationThinkingMark(frame = frame, modifier = Modifier.requiredSize(0.dp))
        }
        compose.waitForIdle()
    }

    @Test
    fun remountedMarkRendersIdenticalPixelsThroughSharedCache() {
        val frame = mutableLongStateOf(1_400_000_000L)
        var shown by mutableStateOf(true)
        compose.setContent {
            if (shown) {
                Box(Modifier.background(Color.Black).testTag("mark")) {
                    ConversationThinkingMark(frame = frame)
                }
            }
        }

        val initial = capturePixels("mark")
        assertMaskedCutoutAndCorners(initial)

        compose.runOnIdle { shown = false }
        compose.waitForIdle()
        compose.runOnIdle { shown = true }
        compose.waitForIdle()

        val remounted = capturePixels("mark")
        assertMaskedCutoutAndCorners(remounted)
        assertTrue(initial.buffer.contentEquals(remounted.buffer))
    }

    private fun renderAt(frame: MutableLongState, nanos: Long): PixelMap {
        compose.runOnIdle { frame.longValue = nanos }
        compose.waitForIdle()
        return capturePixels("mark")
    }

    private fun capturePixels(tag: String): PixelMap = compose.onNodeWithTag(tag).pixels()

    private fun assertSweepHighlight(unswept: PixelMap, swept: PixelMap): Double {
        assertMaskedCutoutAndCorners(unswept)
        assertMaskedCutoutAndCorners(swept)

        var brightenedPixels = 0
        var sumX = 0L
        for (y in 0 until unswept.height) {
            for (x in 0 until unswept.width) {
                val before = unswept[x, y]
                val after = swept[x, y]
                if (before == Color.Black) {
                    assertEquals("sweep leaked onto background at ($x,$y)", Color.Black, after)
                } else {
                    assertTrue(
                        "sweep darkened blue channel at ($x,$y): $before -> $after",
                        after.blue + 0.01f >= before.blue,
                    )
                    if (after.blue - before.blue > 0.12f) {
                        brightenedPixels++
                        sumX += x
                    }
                }
            }
        }
        assertTrue(
            "expected visible sweep highlight band, brightenedPixels=$brightenedPixels",
            brightenedPixels > 40,
        )
        return sumX.toDouble() / brightenedPixels
    }

    private fun assertMaskedCutoutAndCorners(pixels: PixelMap) {
        val lastX = pixels.width - 1
        val lastY = pixels.height - 1
        assertEquals(Color.Black, pixels[0, 0])
        assertEquals(Color.Black, pixels[lastX, 0])
        assertEquals(Color.Black, pixels[0, lastY])
        assertEquals(Color.Black, pixels[lastX, lastY])
        assertEquals(Color.Black, pixels[pixels.width / 2, pixels.height / 2])
    }

    private fun petalPixels(pixels: PixelMap): List<Color> =
        listOf(pixels[32, 10], pixels[54, 32], pixels[32, 54], pixels[11, 32])

    private fun distinctMarkColors(pixels: PixelMap): Int {
        val colors = HashSet<Int>()
        for (y in 12 until 52) {
            for (x in 12 until 52) {
                val p = pixels[x, y]
                if (p != Color.Black) {
                    val r = (p.red * 31).toInt()
                    val g = (p.green * 31).toInt()
                    val b = (p.blue * 31).toInt()
                    colors.add((r shl 10) or (g shl 5) or b)
                }
            }
        }
        return colors.size
    }
}
