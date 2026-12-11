package ai.okou.android

import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.chat.MathRenderOutput
import ai.okou.android.chat.MathRenderRequest
import ai.okou.android.chat.RaTeXMathRenderer
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.graphics.toArgb
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.ceil
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeMathTest {
    @Test
    fun bundledEngineAndFontsDrawInlineAndDisplayFormulasInBothAppearances() = runBlocking {
        val renderer = renderer()
        val formulas =
            listOf(
                false to """\alpha_{1}+\sqrt{x}+\frac{a}{b}""",
                true to """\begin{aligned}a&=\frac{x^2}{\beta}\\ b&=\sqrt{2}\end{aligned}""",
                true to """\begin{pmatrix}1 & 2 \\ 3 & 4 \end{pmatrix}""",
                false to """\ce{2 H2 + O2 -> 2 H2O}""",
            )
        for (dark in listOf(false, true)) {
            val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark)
            val ink = colors.onSurface.toArgb()
            for ((display, source) in formulas) {
                val request = MathRenderRequest(source, display, ink)
                val output = renderer.render(request)
                assertTrue(
                    "Could not typeset $source (dark=$dark)",
                    output is MathRenderOutput.Ready,
                )
                assertSame(output, renderer.render(request))
                assertDrawn(output as MathRenderOutput.Ready, ink, source)
            }
        }
    }

    @Test
    fun invalidInputKeepsTheEngineAvailableForTheNextFormula() = runBlocking {
        val renderer = renderer()
        val ink = android.graphics.Color.BLACK
        for (source in listOf("\u0000", "\\frac{1}{", "x".repeat(10_001))) {
            assertSame(
                MathRenderOutput.Unavailable,
                renderer.render(MathRenderRequest(source, false, ink)),
            )
        }
        assertTrue(
            renderer.render(MathRenderRequest("x + 1", false, ink)) is MathRenderOutput.Ready,
        )
    }

    private fun renderer(): RaTeXMathRenderer =
        RaTeXMathRenderer(InstrumentationRegistry.getInstrumentation().targetContext)

    private fun assertDrawn(output: MathRenderOutput.Ready, ink: Int, source: String) {
        val textSize = 36f
        val metrics = output.metrics
        val width = ceil(metrics.widthEm * textSize).toInt()
        val height = ceil((metrics.ascentEm + metrics.descentEm) * textSize).toInt() + 2
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            output.painter(textSize)(Canvas(bitmap))
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            assertTrue("Formula did not draw with the theme foreground: $source", ink in pixels)
        } finally {
            bitmap.recycle()
        }
    }
}
