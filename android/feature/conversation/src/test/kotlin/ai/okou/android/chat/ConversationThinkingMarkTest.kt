package ai.okou.android.chat

import ai.okou.android.ContentComposeFixture
import ai.okou.android.pixels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-xxxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationThinkingMarkTest : ContentComposeFixture() {

    @Composable
    private fun TestMark(frame: LongState?, tag: String = "mark") {
        Box(Modifier.background(Color.Black).testTag(tag)) { ConversationThinkingMark(frame) }
    }

    @Test
    fun staticAndNullFramesRenderIdenticalMaskedOrangeMark() {
        val staticFrame = mutableLongStateOf(STATIC_RUNNING_FRAME)
        compose.setContent {
            Row {
                TestMark(null, "null-frame")
                TestMark(staticFrame, "static-frame")
            }
        }

        val nullPixels = capturePixels("null-frame")
        val staticPixels = capturePixels("static-frame")
        assertEquals(64, staticPixels.width)
        assertEquals(64, staticPixels.height)
        assertTrue(nullPixels.buffer.contentEquals(staticPixels.buffer))
        assertMaskedCutoutAndCorners(staticPixels)

        val petals = petalPixels(staticPixels)
        val allOrange = petals.all { it.red > 0.9f && it.green in 0.3f..0.75f && it.blue < 0.25f }
        assertTrue("expected orange mark pixels on cardinal petals", allOrange)
    }

    @Test
    fun animatedMarkChangesPaletteAndReturnsToOrange() {
        val frame = mutableLongStateOf(0L)
        compose.setContent { TestMark(frame) }
        val orange = capturePixels("mark")
        assertMaskedCutoutAndCorners(orange)
        assertTrue(petalPixels(orange).all { it.red > it.blue + 0.5f })

        val blue = renderAt(frame, 4_000_000_000L)
        assertMaskedCutoutAndCorners(blue)
        val message = "expected blue palette at 4.0 s"
        assertTrue(message, petalPixels(blue).all { it.blue > it.red + 0.2f })

        val wrapped = renderAt(frame, 56_000_000_000L)
        assertTrue(orange.buffer.contentEquals(wrapped.buffer))
    }

    @Test
    fun sweepStaysInsideTheMark() {
        // Same palette and breath, different positions of the highlight.
        val frame = mutableLongStateOf(49_000_000_000L)
        compose.setContent { TestMark(frame) }
        val before = capturePixels("mark")
        val swept = renderAt(frame, 1_400_000_000L)
        val background = Color.Black.toArgb()
        assertTrue(
            "Sweep leaked outside the mark",
            before.buffer.indices.all {
                before.buffer[it] != background || swept.buffer[it] == background
            },
        )
        assertTrue(
            "Expected a visible highlight",
            before.buffer.indices.any {
                Color(swept.buffer[it]).blue > Color(before.buffer[it]).blue + 0.12f
            },
        )
    }

    private fun renderAt(frame: MutableLongState, nanos: Long): PixelMap {
        updateAndSettle { frame.longValue = nanos }
        return capturePixels("mark")
    }

    private fun capturePixels(tag: String): PixelMap = compose.onNodeWithTag(tag).pixels()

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
}
