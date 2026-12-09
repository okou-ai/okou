package ai.okou.android

import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.chat.ConversationMermaidRenderer
import ai.okou.android.chat.MermaidRenderRequest
import android.graphics.Bitmap
import androidx.compose.ui.graphics.toArgb
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeMermaidTest {
    @Test
    fun packagedRendererDrawsChineseDiagramsOfflineInBothAppearances() =
        runBlocking(Dispatchers.Main) {
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
            val renderer = ConversationMermaidRenderer(app)
            val flowchart = request(conversationMermaidExamples.getValue("flowchart"))

            val flow = renderer.render(flowchart)
            val bitmap = requireNotNull(flow.bitmap)
            assertSame(flow, renderer.render(flowchart))
            val pixels = bitmap.pixels()
            assertTrue(flowchart.surface in pixels)
            assertTrue(flowchart.accent in pixels)
            assertNotNull(renderer.render(request("graph TD\n A & B --> C")).bitmap)
            assertNull(renderer.render(request("flowchart LR\n A --> B\n B -->")).bitmap)
            assertNull(
                renderer.render(request("journey\n section Launch\n  Prepare: 5: Team")).bitmap,
            )

            for (dark in listOf(false, true)) {
                for ((family, source) in conversationMermaidExamples) {
                    val request = request(source, dark)
                    val bitmap =
                        requireNotNull(renderer.render(request).bitmap) {
                            "Missing $family (dark=$dark)"
                        }
                    assertTrue(
                        "Blank $family (dark=$dark)",
                        bitmap.pixels().any { it != request.card },
                    )
                }
            }
        }

    private fun request(source: String, dark: Boolean = false): MermaidRenderRequest {
        val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark)
        return MermaidRenderRequest(
            source,
            surface = colors.surface.toArgb(),
            card = colors.surfaceContainerLow.toArgb(),
            text = colors.onSurface.toArgb(),
            muted = colors.onSurfaceVariant.toArgb(),
            accent = colors.secondaryContainer.toArgb(),
            accentText = colors.onSecondaryContainer.toArgb(),
        )
    }

    private fun Bitmap.pixels() =
        IntArray(width * height).also {
            getPixels(it, 0, width, 0, 0, width, height)
        }
}
