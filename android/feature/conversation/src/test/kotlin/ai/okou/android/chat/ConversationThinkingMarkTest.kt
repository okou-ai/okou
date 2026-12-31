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
